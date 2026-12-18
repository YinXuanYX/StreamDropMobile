package dev.streamdroplet.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LinkReviewStateTest {
    @Test
    fun linkReviewRequestsUseTheSavedDefaults() {
        val parsed = Links.parse("https://example.com/a https://example.com/b")
        val state = LinkReviewState(parsed, DownloadDefaults(mode = MediaKind.AUDIO, audioFormat = AudioFormat.M4A, m4aBitrate = 192))
        assertEquals(OutputChoice.Audio(AudioFormat.M4A, 192), state.output)
        assertTrue(state.requests.all { it.output == state.output && it.embedCover })
        assertEquals(state.output, state.remove(state.sources.first().key).output)
        assertEquals(OutputChoice.Video(VideoContainer.MP4, VideoQuality.P1080), LinkReviewState(parsed).output)
    }
}
