package dev.streamdroplet.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class DownloadRequestTest {
    private val source = SourceRef(
        "https://www.youtube.com/watch?v=aqz-KE-bpKQ",
        SourceKey("youtube:aqz-KE-bpKQ"),
        SourceKind.ITEM,
        SiteKey("youtube.com")
    )
    private val video = DownloadRequest(
        source = source,
        output = OutputChoice.Video(VideoContainer.MP4, VideoQuality.P1080),
        streams = StreamPick("299", "258", false),
        embedCover = false
    )
    private val audio = DownloadRequest(
        source = source.copy(site = null),
        output = OutputChoice.Audio(AudioFormat.MP3, 320),
        streams = StreamPick(null, "258", false),
        embedCover = true
    )
    private val golden = """{"version":1,""" +
        """"source":{"input":"https://www.youtube.com/watch?v=aqz-KE-bpKQ","key":"youtube:aqz-KE-bpKQ","kind":"ITEM","site":"youtube.com"},""" +
        """"output":{"type":"video","container":"MP4","quality":"P1080"},""" +
        """"streams":{"videoId":"299","audioId":"258","encodeAudioToAac":false},""" +
        """"embedCover":false,"embedMetadata":true}"""

    @Test
    fun videoAndAudioRequestsSurviveARoundTrip() {
        assertEquals(video, Requests.decode(Requests.encode(video)))
        assertEquals(audio, Requests.decode(Requests.encode(audio)))
    }

    @Test
    fun versionOneJsonKeepsItsFieldNamesAndTypeDiscriminator() {
        assertEquals(video, Requests.decode(golden))
        assertEquals(golden, Requests.encode(video))
    }

    @Test
    fun audioJsonUsesTheAudioDiscriminatorAndNullStreams() {
        val json = """{"version":1,"source":{"input":"x","key":"k","kind":"COLLECTION","site":null},""" +
            """"output":{"type":"audio","format":"FLAC","bitrateKbps":null},"streams":null,"embedCover":true,"embedMetadata":false}"""

        val expected = DownloadRequest(
            source = SourceRef("x", SourceKey("k"), SourceKind.COLLECTION, null),
            output = OutputChoice.Audio(AudioFormat.FLAC, null),
            streams = null,
            embedCover = true,
            embedMetadata = false
        )
        assertEquals(expected, Requests.decode(json))
        assertEquals(json, Requests.encode(expected))
    }

    @Test
    fun unknownFieldsAreIgnored() {
        val json = golden.replace(""""embedCover":false""", """"embedCover":false,"trim":{"startSec":5},"subtitles":["en"]""")

        assertEquals(video, Requests.decode(json))
    }

    @Test
    fun missingEmbedMetadataDecodesAsTrue() {
        val json = golden.replace(""","embedMetadata":true""", "")

        assertEquals(true, Requests.decode(json).embedMetadata)
        assertEquals(video, Requests.decode(json))
    }

    @Test
    fun outputSignatures() {
        assertEquals("video/mp4/1080", Requests.outputSignature(OutputChoice.Video(VideoContainer.MP4, VideoQuality.P1080)))
        assertEquals("video/mkv/best", Requests.outputSignature(OutputChoice.Video(VideoContainer.MKV, VideoQuality.BEST)))
        assertEquals("video/webm/2160", Requests.outputSignature(OutputChoice.Video(VideoContainer.WEBM, VideoQuality.P2160)))
        assertEquals("audio/mp3/320", Requests.outputSignature(OutputChoice.Audio(AudioFormat.MP3, 320)))
        assertEquals("audio/m4a/original", Requests.outputSignature(OutputChoice.Audio(AudioFormat.M4A, null)))
        assertEquals("audio/flac/original", Requests.outputSignature(OutputChoice.Audio(AudioFormat.FLAC, null)))
    }

    @Test
    fun formatLabels() {
        assertEquals("MP4 · 1080p", Requests.formatLabel(OutputChoice.Video(VideoContainer.MP4, VideoQuality.P1080)))
        assertEquals("MP4 · Best", Requests.formatLabel(OutputChoice.Video(VideoContainer.MP4, VideoQuality.BEST)))
        assertEquals("WebM · 720p", Requests.formatLabel(OutputChoice.Video(VideoContainer.WEBM, VideoQuality.P720)))
        assertEquals("MP3 · 320 kbps", Requests.formatLabel(OutputChoice.Audio(AudioFormat.MP3, 320)))
        assertEquals("M4A · Original", Requests.formatLabel(OutputChoice.Audio(AudioFormat.M4A, null)))
        assertEquals("FLAC", Requests.formatLabel(OutputChoice.Audio(AudioFormat.FLAC, null)))
        assertEquals("WAV", Requests.formatLabel(OutputChoice.Audio(AudioFormat.WAV, null)))
        assertEquals("Opus · Original", Requests.formatLabel(OutputChoice.Audio(AudioFormat.OPUS, null)))
    }

    @Test
    fun activeKeySeparatesOutputsOfTheSameSource() {
        val mp3 = video.copy(output = OutputChoice.Audio(AudioFormat.MP3, 320), streams = StreamPick(null, "258", false))

        assertEquals("youtube:aqz-KE-bpKQ|video/mp4/1080", Requests.activeKey(video))
        assertEquals("youtube:aqz-KE-bpKQ|audio/mp3/320", Requests.activeKey(mp3))
        assertNotEquals(Requests.activeKey(video), Requests.activeKey(mp3))
        assertEquals(Requests.activeKey(video), Requests.activeKey(video.copy()))
    }

    @Test
    fun activeKeyIgnoresTheLinkSpellingAndCover() {
        val reshared = video.copy(source = source.copy(input = "https://youtu.be/aqz-KE-bpKQ?si=abc"), embedCover = true)

        assertEquals(Requests.activeKey(video), Requests.activeKey(reshared))
    }
}
