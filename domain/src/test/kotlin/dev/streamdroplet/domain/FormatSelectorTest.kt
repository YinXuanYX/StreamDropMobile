package dev.streamdroplet.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FormatSelectorTest {
    private fun fixture(name: String): MediaInfo {
        val json = checkNotNull(javaClass.getResource("/analysis/$name")) { name }.readText()
        return (MediaInfoParser.parse(json) as Analysis.Item).info
    }

    private val youtube by lazy { FormatSelector.options(fixture("youtube-aqz-KE-bpKQ.json")) }
    private val soundcloud by lazy { FormatSelector.options(fixture("soundcloud-flickermood.json")) }

    private fun format(
        id: String,
        ext: String = "mp4",
        vcodec: String? = null,
        acodec: String? = null,
        width: Int? = null,
        height: Int? = null,
        filesize: Long? = 1_000_000
    ) = MediaFormat(
        id = id, ext = ext, vcodec = vcodec, acodec = acodec, width = width, height = height, fps = 30.0, tbr = 1000.0,
        abr = if (acodec != null) 128.0 else null, asr = null, channels = null, filesize = filesize, filesizeApprox = null,
        protocol = "https", dynamicRange = "SDR", languagePreference = null, formatNote = null, hasDrm = false, isDrc = false
    )

    private fun info(vararg formats: MediaFormat) = MediaInfo("x", "Generic", "t", "u", 100.0, null, null, null, formats.toList())

    private fun OutputOptions.ids(container: VideoContainer, quality: VideoQuality): String {
        val pick = video.getValue(container).single { it.quality == quality }.pick
        return listOfNotNull(pick.videoId, pick.audioId).joinToString("+")
    }

    @Test
    fun youtubeVideoPicksEqualYtDlp() {
        assertEquals("299+258", youtube.ids(VideoContainer.MP4, VideoQuality.P1080))
        assertEquals("298+258", youtube.ids(VideoContainer.MP4, VideoQuality.P720))
        assertEquals("308+258", youtube.ids(VideoContainer.MP4, VideoQuality.P1440))
        assertEquals("315+258", youtube.ids(VideoContainer.MP4, VideoQuality.BEST))
        assertEquals("303+251", youtube.ids(VideoContainer.WEBM, VideoQuality.P1080))
        assertEquals("315+251", youtube.ids(VideoContainer.WEBM, VideoQuality.BEST))
        assertEquals("399+258", youtube.ids(VideoContainer.MKV, VideoQuality.P1080))
        assertEquals("401+258", youtube.ids(VideoContainer.MKV, VideoQuality.BEST))
    }

    @Test
    fun youtubeAudioSourcesEqualYtDlp() {
        assertEquals(listOf("258"), youtube.audio.getValue(AudioFormat.MP3).map { it.sourceId }.distinct())
        assertEquals("258", youtube.audio.getValue(AudioFormat.M4A).single { it.bitrateKbps == null }.sourceId)
        assertEquals("251", youtube.audio.getValue(AudioFormat.OPUS).single { it.bitrateKbps == null }.sourceId)
    }

    @Test
    fun youtubeRowsCarryLabelsAndExactSizes() {
        val mp4 = youtube.video.getValue(VideoContainer.MP4)
        assertEquals(VideoQuality.entries, mp4.map { it.quality })
        val p1080 = mp4.single { it.quality == VideoQuality.P1080 }
        assertEquals("1080p · H.264", p1080.label)
        assertEquals(SizeEstimate.Exact(282_209_171L + 30_767_611L), p1080.size)
        assertEquals("Best · 2160p · VP9", mp4.first().label)
        assertEquals("Best · 2160p · AV1", youtube.video.getValue(VideoContainer.MKV).first().label)
        assertEquals(OutputChoice.Video(VideoContainer.MP4, VideoQuality.BEST), FormatSelector.defaultChoice(youtube))
        assertEquals(Recommendation(OutputChoice.Video(VideoContainer.MP4, VideoQuality.BEST), RecommendationReason.BEST_VIDEO_COMPATIBLE), youtube.recommendedVideo)
        assertEquals(Recommendation(OutputChoice.Audio(AudioFormat.M4A, null), RecommendationReason.AUDIO_ORIGINAL), youtube.recommendedAudio)
        assertFalse(youtube.hasLosslessAudioSource)
    }

    @Test
    fun soundcloudIsAudioOnlyWithApproximateSizes() {
        assertTrue(soundcloud.video.values.all { it.isEmpty() })
        assertEquals(OutputChoice.Audio(AudioFormat.M4A, null), FormatSelector.defaultChoice(soundcloud))
        assertEquals(Recommendation(OutputChoice.Audio(AudioFormat.M4A, null), RecommendationReason.AUDIO_ORIGINAL), soundcloud.recommendedAudio)
        assertFalse(soundcloud.hasLosslessAudioSource)
        assertEquals(listOf(128, 192, 256, 320), soundcloud.audio.getValue(AudioFormat.MP3).map { it.bitrateKbps })
        assertEquals(listOf(null, 128, 192, 256), soundcloud.audio.getValue(AudioFormat.M4A).map { it.bitrateKbps })
        val options = soundcloud.audio.values.flatten()
        assertEquals(AudioFormat.entries.toSet(), options.map { it.format }.toSet())
        assertTrue(options.all { it.size is SizeEstimate.About })
        assertEquals(SizeEstimate.About(4_277_720), soundcloud.audio.getValue(AudioFormat.M4A).first().size)
        assertEquals(SizeEstimate.About(41_066_112), soundcloud.audio.getValue(AudioFormat.WAV).single().size)
        assertEquals(listOf(true, true, true, true, false), AudioFormat.entries.map { soundcloud.audio.getValue(it).first().coverSupported })
    }

    @Test
    fun labelsSizes() {
        assertEquals("289 MB", Sizes.label(289_400_000))
        assertEquals("290 MB", Sizes.label(289_500_000))
        assertEquals("1.2 GB", Sizes.label(1_234_000_000))
        assertEquals("1 MB", Sizes.label(400_000))
        assertEquals("1.5 GB", Sizes.label(1_468_852_876))
    }

    @Test
    fun labelsDurations() {
        assertEquals("2:29", Durations.label(149.9))
        assertEquals("0:05", Durations.label(5.0))
        assertEquals("59:59", Durations.label(3599.0))
        assertEquals("1:02:03", Durations.label(3723.4))
    }

    @Test
    fun namesCodecs() {
        val names = listOf("avc1.64002A", "hev1.1.6.L93", "hvc1.2.4", "vp9", "vp09.00.41.08", "av01.0.09M.08", "vp8.0", null, "theora.1", "mp4a.40.2")
            .map(::codecName)
        assertEquals(listOf("H.264", "HEVC", "HEVC", "VP9", "VP9", "AV1", "VP8", "", "THEORA", "MP4A"), names)
    }

    @Test
    fun bucketsPortraitWideAndFourByThreeAs1080p() {
        listOf(1080 to 1920, 1920 to 800, 1440 to 1080).forEach { (width, height) ->
            val options = FormatSelector.options(info(format("v", vcodec = "avc1.640028", width = width, height = height), format("a", acodec = "mp4a.40.2")))
            assertEquals("${width}x$height", listOf(VideoQuality.BEST, VideoQuality.P1080), options.video.getValue(VideoContainer.MKV).map { it.quality })
        }
    }

    @Test
    fun mp4WithoutAacEncodesTheBestAudio() {
        val options = FormatSelector.options(
            info(format("v", vcodec = "vp9", width = 1280, height = 720), format("o", ext = "webm", acodec = "opus"))
        )
        val p720 = options.video.getValue(VideoContainer.MP4).single { it.quality == VideoQuality.P720 }
        assertEquals(StreamPick("v", "o", encodeAudioToAac = true), p720.pick)
        assertEquals("720p · VP9 · audio converted to AAC", p720.label)
        assertEquals(listOf("720p", "VP9", "audio converted to AAC"), listOf(p720.heading, p720.codec, p720.note))
        assertEquals(SizeEstimate.About(1_000_000 + 2_400_000), p720.size)
        assertEquals(StreamPick("v", "o", encodeAudioToAac = false), options.video.getValue(VideoContainer.MKV).first().pick)
    }

    @Test
    fun mp3CopiesKeepTheSourceRateAndSize() {
        val source = format("m", ext = "mp3", acodec = "mp3").copy(abr = 159.7)
        val options = FormatSelector.options(info(source)).audio
        val mp3 = options.getValue(AudioFormat.MP3).single { it.bitrateKbps == 320 }
        assertEquals(160, mp3.copiedKbps)
        assertEquals(SizeEstimate.Exact(1_000_000), mp3.size)
        assertTrue(options.getValue(AudioFormat.M4A).all { it.copiedKbps == null })
    }

    @Test
    fun originalM4aNeedsAnAacSource() {
        val opus = format("o", ext = "webm", acodec = "opus")
        val aac = format("a", ext = "m4a", acodec = "mp4a.40.2").copy(abr = 96.0)

        fun m4a(vararg formats: MediaFormat) =
            FormatSelector.options(info(*formats)).audio.getValue(AudioFormat.M4A).map { it.bitrateKbps to it.sourceId }

        assertEquals(listOf(128 to "o", 192 to "o", 256 to "o"), m4a(opus))
        assertEquals(listOf(null to "a", 128 to "o", 192 to "o", 256 to "o"), m4a(opus, aac))
        assertEquals(null to "a", m4a(aac.copy(acodec = "aac")).first())
    }

    @Test
    fun archiveOffersTheProgressiveMp4WithoutCodecFields() {
        val options = FormatSelector.options(fixture("archiveorg-big-buck-bunny.json"))
        val mp4 = options.video.getValue(VideoContainer.MP4).single { it.quality == VideoQuality.P360 }
        assertEquals(StreamPick("1", null, false), mp4.pick)
        assertEquals("360p · H.264", mp4.label)
        assertEquals(SizeEstimate.Exact(61_878_609), mp4.size)
        assertEquals("1", options.ids(VideoContainer.MP4, VideoQuality.BEST))
        assertEquals("2", options.ids(VideoContainer.MKV, VideoQuality.BEST))
        assertEquals("Best · 720p", options.video.getValue(VideoContainer.MKV).first().label)
        assertTrue(options.video.getValue(VideoContainer.WEBM).isEmpty())
    }

    @Test
    fun videoHintsCannotOverrideExplicitNoneOrDrm() {
        val json = """
            {"id":"example","extractor_key":"Generic","formats":[
              {"format_id":"audio","vcodec":"none","acodec":"aac","width":640,"height":360,"video_ext":"mp4","ext":"mp4"},
              {"format_id":"drm","has_drm":true,"width":640,"height":360,"video_ext":"mp4","ext":"mp4"},
              {"format_id":"missing","width":640,"height":360,"video_ext":"none","ext":"mp4"}
            ]}
        """
        val options = FormatSelector.options((MediaInfoParser.parse(json) as Analysis.Item).info)
        assertTrue(options.video.values.all { it.isEmpty() })
        assertEquals("audio", options.audio.getValue(AudioFormat.MP3).first().sourceId)
    }

    @Test
    fun tiktokPrefersH264WithinATierButKeepsTheHighestResolution() {
        val info = fixture("tiktok-7106594312292453675.json")
        val options = FormatSelector.options(info)
        assertEquals("bytevc1_1080p_1094429-0", options.ids(VideoContainer.MP4, VideoQuality.BEST))
        assertEquals("HEVC", options.video.getValue(VideoContainer.MP4).first().codec)

        val sameTier = info.formats.filter { it.id == "h264_540p_547575-0" || it.id == "bytevc1_540p_555965-0" }
        val choices = FormatSelector.options(info.copy(formats = sameTier))
        assertEquals("h264_540p_547575-0", choices.ids(VideoContainer.MP4, VideoQuality.BEST))
        assertEquals("H.264", choices.video.getValue(VideoContainer.MP4).first().codec)
        assertEquals("bytevc1_540p_555965-0", choices.ids(VideoContainer.MKV, VideoQuality.BEST))
    }

    @Test
    fun progressiveOnlySourceUsesTheCombinedId() {
        val options = FormatSelector.options(info(format("p", vcodec = "avc1.42001E", acodec = "mp4a.40.2", width = 640, height = 360)))
        val picks = options.video.getValue(VideoContainer.MP4).map { it.pick }
        assertEquals(listOf(StreamPick("p", null, false), StreamPick("p", null, false)), picks)
        assertEquals(listOf("p"), options.audio.getValue(AudioFormat.MP3).map { it.sourceId }.distinct())
    }

    @Test
    fun webmWithoutWebmStreamsIsEmpty() {
        val options = FormatSelector.options(info(format("v", vcodec = "avc1.640028", width = 1920, height = 1080), format("a", acodec = "mp4a.40.2")))
        assertEquals(emptyList<VideoOption>(), options.video.getValue(VideoContainer.WEBM))
        assertEquals(2, options.video.getValue(VideoContainer.MP4).size)
    }

    @Test
    fun webmSkipsStreamsWithCodecsItCannotHold() {
        fun webm(vararg formats: MediaFormat) = FormatSelector.options(info(*formats)).video.getValue(VideoContainer.WEBM)

        val opus = format("o", ext = "webm", acodec = "opus")
        val vp9 = format("v", ext = "webm", vcodec = "vp9", width = 1920, height = 1080)
        val badVideo = format("bv", ext = "webm", vcodec = "avc1.640028", width = 1920, height = 1080)
        val badAudio = format("ba", ext = "webm", acodec = "mp4a.40.2")
        val badSound = format("bp", ext = "webm", vcodec = "vp8", acodec = "mp4a.40.2", width = 1920, height = 1080)

        assertEquals(emptyList<VideoOption>(), webm(badVideo, opus))
        assertEquals(emptyList<VideoOption>(), webm(vp9, badAudio))
        assertEquals(emptyList<VideoOption>(), webm(badSound, opus))
        assertEquals(StreamPick("v", "o", false), webm(badSound, badVideo, vp9, badAudio, opus).first().pick)
    }

    @Test
    fun webmKeepsProgressiveAndSilentStreams() {
        val progressive = format("p", ext = "webm", vcodec = "vp8.0", acodec = "vorbis", width = 640, height = 360)
        val silent = format("s", ext = "webm", vcodec = "vp9", width = 1280, height = 720)
        val mp4Sound = format("m", vcodec = "avc1.42001E", acodec = "mp4a.40.2", width = 640, height = 360)

        fun webm(vararg formats: MediaFormat) = FormatSelector.options(info(*formats)).video.getValue(VideoContainer.WEBM).map { it.pick }

        assertEquals(List(2) { StreamPick("p", null, false) }, webm(progressive))
        assertEquals(List(2) { StreamPick("s", null, false) }, webm(silent))
        assertEquals(emptyList<StreamPick>(), webm(silent, mp4Sound))
    }

    @Test
    fun defaultPicksBestAvailableVideoQuality() {
        val options = FormatSelector.options(
            info(
                format("v720", vcodec = "avc1.4D401F", width = 1280, height = 720),
                format("v480", vcodec = "avc1.4D401F", width = 854, height = 480),
                format("a", acodec = "mp4a.40.2")
            )
        )
        assertEquals(OutputChoice.Video(VideoContainer.MP4, VideoQuality.BEST), FormatSelector.defaultChoice(options))
    }

    @Test
    fun videoRecommendsMkvWhenMp4WouldReencodeAudioOrDropHdr() {
        val opusOnly = FormatSelector.options(
            info(
                format("v", ext = "webm", vcodec = "vp9", width = 1920, height = 1080),
                format("o", ext = "webm", acodec = "opus")
            )
        )
        assertEquals(
            Recommendation(OutputChoice.Video(VideoContainer.MKV, VideoQuality.BEST), RecommendationReason.BEST_VIDEO_NATIVE),
            opusOnly.recommendedVideo
        )

        val hdr = FormatSelector.options(
            info(
                format("sdr", ext = "mp4", vcodec = "avc1.64002A", width = 3840, height = 2160).copy(dynamicRange = "SDR"),
                format("hdr", ext = "webm", vcodec = "vp9", width = 3840, height = 2160).copy(dynamicRange = "HDR10"),
                format("a", ext = "m4a", acodec = "mp4a.40.2")
            )
        )
        assertEquals(
            Recommendation(OutputChoice.Video(VideoContainer.MKV, VideoQuality.BEST), RecommendationReason.BEST_VIDEO_NATIVE),
            hdr.recommendedVideo
        )
    }

    @Test
    fun audioRecommendsNativeOpusOrMp3WithoutFakeLossless() {
        val ytOpus = FormatSelector.options(
            MediaInfo(
                id = "yt1",
                extractorKey = "Youtube",
                title = "t",
                uploader = "u",
                durationSec = 100.0,
                thumbnailUrl = null,
                liveStatus = null,
                webpageUrl = "https://www.youtube.com/watch?v=yt1",
                formats = listOf(
                    format("140", ext = "m4a", acodec = "mp4a.40.2").copy(abr = 128.0, channels = 2),
                    format("251", ext = "webm", acodec = "opus").copy(abr = 152.0, channels = 2)
                )
            )
        )
        assertEquals(
            Recommendation(OutputChoice.Audio(AudioFormat.OPUS, null), RecommendationReason.AUDIO_ORIGINAL),
            ytOpus.recommendedAudio
        )
        assertFalse(ytOpus.hasLosslessAudioSource)

        val mp3Source = FormatSelector.options(info(format("m", ext = "mp3", acodec = "mp3").copy(abr = 192.0)))
        assertEquals(
            Recommendation(OutputChoice.Audio(AudioFormat.MP3, 320), RecommendationReason.AUDIO_ORIGINAL),
            mp3Source.recommendedAudio
        )
    }

    @Test
    fun audioRecommendsFlacForTrueLosslessButNeverForYouTube() {
        val bandcamp = FormatSelector.options(
            MediaInfo(
                id = "bc1",
                extractorKey = "Bandcamp",
                title = "t",
                uploader = "u",
                durationSec = 100.0,
                thumbnailUrl = null,
                liveStatus = null,
                webpageUrl = "https://artist.bandcamp.com/track/demo",
                formats = listOf(
                    format("mp3", ext = "mp3", acodec = "mp3").copy(abr = 128.0, channels = 2),
                    format("flac", ext = "flac", acodec = "flac").copy(abr = null, tbr = null, channels = 2)
                )
            )
        )
        assertTrue(bandcamp.hasLosslessAudioSource)
        assertEquals(
            Recommendation(OutputChoice.Audio(AudioFormat.FLAC, null), RecommendationReason.AUDIO_LOSSLESS),
            bandcamp.recommendedAudio
        )

        val deceptiveYoutube = FormatSelector.options(
            MediaInfo(
                id = "yt2",
                extractorKey = "Youtube",
                title = "t",
                uploader = "u",
                durationSec = 100.0,
                thumbnailUrl = null,
                liveStatus = null,
                webpageUrl = "https://www.youtube.com/watch?v=yt2",
                formats = listOf(
                    format("fake", ext = "flac", acodec = "flac").copy(abr = 900.0, channels = 2),
                    format("251", ext = "webm", acodec = "opus").copy(abr = 140.0, channels = 2)
                )
            )
        )
        assertFalse(deceptiveYoutube.hasLosslessAudioSource)
        assertEquals(
            Recommendation(OutputChoice.Audio(AudioFormat.OPUS, null), RecommendationReason.AUDIO_ORIGINAL),
            deceptiveYoutube.recommendedAudio
        )

        val vorbisOnly = FormatSelector.options(info(format("v", ext = "ogg", acodec = "vorbis").copy(abr = 192.0)))
        assertFalse(vorbisOnly.hasLosslessAudioSource)
        assertEquals(
            Recommendation(OutputChoice.Audio(AudioFormat.M4A, 256), RecommendationReason.AUDIO_HIGH_BITRATE),
            vorbisOnly.recommendedAudio
        )

        val videoWithTrueLosslessAudio = FormatSelector.options(
            MediaInfo(
                id = "ia1",
                extractorKey = "ArchiveOrg",
                title = "t",
                uploader = "u",
                durationSec = 100.0,
                thumbnailUrl = null,
                liveStatus = null,
                webpageUrl = "https://archive.org/details/demo",
                formats = listOf(
                    format("v", ext = "mp4", vcodec = "avc1.640028", width = 1920, height = 1080),
                    format("aac", ext = "m4a", acodec = "mp4a.40.2").copy(abr = 128.0, channels = 2),
                    format("flac", ext = "flac", acodec = "flac").copy(abr = null, tbr = null, channels = 2)
                )
            )
        )
        assertEquals(
            Recommendation(OutputChoice.Video(VideoContainer.MKV, VideoQuality.BEST), RecommendationReason.BEST_VIDEO_NATIVE),
            videoWithTrueLosslessAudio.recommendedVideo
        )
    }
}
