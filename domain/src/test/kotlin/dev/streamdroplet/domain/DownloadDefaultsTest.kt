package dev.streamdroplet.domain

import org.junit.Assert.assertEquals
import org.junit.Test

class DownloadDefaultsTest {
    private fun fixture(name: String): OutputOptions {
        val json = checkNotNull(javaClass.getResource("/analysis/$name.json")).readText()
        return FormatSelector.options((MediaInfoParser.parse(json) as Analysis.Item).info)
    }

    private val video by lazy { fixture("youtube-aqz-KE-bpKQ") }
    private val track by lazy { fixture("soundcloud-flickermood") }

    @Test
    fun automaticKeepsRecommendationsForBothKindsOfSource() {
        val automatic = DownloadDefaults()
        assertEquals(OutputChoice.Video(VideoContainer.MP4, VideoQuality.BEST), automatic.choice(video))
        assertEquals(OutputChoice.Audio(AudioFormat.M4A, null), automatic.choice(track))
    }

    @Test
    fun audioDefaultsApplyToVideoLinksAndToTheAudioTab() {
        val defaults = DownloadDefaults(mode = MediaKind.AUDIO, audioFormat = AudioFormat.FLAC)
        assertEquals(OutputChoice.Audio(AudioFormat.FLAC, null), defaults.choice(video))
        assertEquals(OutputChoice.Audio(AudioFormat.FLAC, null), defaults.copy(mode = MediaKind.VIDEO).choice(track))
        assertEquals(OutputChoice.Audio(AudioFormat.FLAC, null), defaults.choice(video, MediaKind.AUDIO))
        assertEquals(OutputChoice.Video(VideoContainer.MP4, VideoQuality.BEST), defaults.choice(video, MediaKind.VIDEO))
    }

    @Test
    fun mp3AndM4aRememberSeparateBitratesAndOriginalNeedsAac() {
        val defaults = DownloadDefaults(mode = MediaKind.AUDIO, audioFormat = AudioFormat.MP3, mp3Bitrate = 192, m4aBitrate = 128)
        assertEquals(OutputChoice.Audio(AudioFormat.MP3, 192), defaults.choice(video))
        assertEquals(OutputChoice.Audio(AudioFormat.M4A, 128), defaults.audio(video, AudioFormat.M4A))
        val original = defaults.copy(audioFormat = AudioFormat.M4A, m4aBitrate = null)
        assertEquals(OutputChoice.Audio(AudioFormat.M4A, null), original.choice(track))
        val encoded = track.audio.getValue(AudioFormat.M4A).filter { it.bitrateKbps != null }
        val noAac = track.copy(audio = mapOf(AudioFormat.M4A to encoded))
        assertEquals(OutputChoice.Audio(AudioFormat.M4A, 256), original.choice(noAac))
    }

    @Test
    fun videoUsesTheRequestedFormatAndNearestLowerAvailableTier() {
        val defaults = DownloadDefaults(videoContainer = VideoContainer.WEBM, videoQuality = VideoQuality.P1080)
        assertEquals(OutputChoice.Video(VideoContainer.WEBM, VideoQuality.P1080), defaults.choice(video))
        val sparse = video.video.getValue(VideoContainer.WEBM).filter { it.quality != VideoQuality.P1080 }
        val without1080 = video.copy(video = video.video + (VideoContainer.WEBM to sparse))
        assertEquals(OutputChoice.Video(VideoContainer.WEBM, VideoQuality.P720), defaults.choice(without1080))
        val noWebm = video.copy(video = video.video - VideoContainer.WEBM)
        assertEquals(OutputChoice.Video(VideoContainer.MP4, VideoQuality.P1080), defaults.choice(noWebm))
    }

    @Test
    fun audioPreferenceCannotSelectAnAbsentAudioStream() {
        val silent = video.copy(audio = emptyMap(), recommendedAudio = null)
        val defaults = DownloadDefaults(mode = MediaKind.AUDIO, audioFormat = AudioFormat.WAV)
        assertEquals(OutputChoice.Video(VideoContainer.MP4, VideoQuality.BEST), defaults.choice(silent))
    }

    @Test
    fun reviewsStartFromTheSavedPreferencesWithoutKnowingAnyFormats() {
        assertEquals(OutputChoice.Video(VideoContainer.MP4, VideoQuality.P1080), DownloadDefaults().reviewChoice())
        val video = DownloadDefaults(mode = MediaKind.VIDEO, videoContainer = VideoContainer.WEBM, videoQuality = VideoQuality.P720)
        assertEquals(OutputChoice.Video(VideoContainer.WEBM, VideoQuality.P720), video.reviewChoice())
        assertEquals(OutputChoice.Video(VideoContainer.WEBM, VideoQuality.P720), video.copy(mode = null).reviewChoice())

        val audio = DownloadDefaults(mode = MediaKind.AUDIO, mp3Bitrate = 192, m4aBitrate = 128)
        assertEquals(OutputChoice.Audio(AudioFormat.MP3, 192), audio.reviewChoice())
        assertEquals(OutputChoice.Audio(AudioFormat.M4A, 128), audio.copy(audioFormat = AudioFormat.M4A).reviewChoice())
        assertEquals(OutputChoice.Audio(AudioFormat.M4A, null), audio.copy(audioFormat = AudioFormat.M4A, m4aBitrate = null).reviewChoice())
        assertEquals(OutputChoice.Audio(AudioFormat.FLAC, null), audio.copy(audioFormat = AudioFormat.FLAC).reviewChoice())
        assertEquals(OutputChoice.Video(VideoContainer.MP4, VideoQuality.P1080), audio.reviewChoice(MediaKind.VIDEO))
        assertEquals(OutputChoice.Audio(AudioFormat.MP3, 192), video.copy(mp3Bitrate = 192).reviewChoice(MediaKind.AUDIO))
    }

    @Test
    fun onlyAudioEmbedsTheCoverAndOnlyWhenTheSettingAllowsIt() {
        val audio = OutputChoice.Audio(AudioFormat.MP3, 320)
        assertEquals(true, DownloadDefaults().embedCover(audio))
        assertEquals(false, DownloadDefaults(embedCoverAudio = false).embedCover(audio))
        assertEquals(false, DownloadDefaults().embedCover(OutputChoice.Video(VideoContainer.MP4, VideoQuality.P1080)))
    }
}
