package dev.streamdroplet.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class HostsTest {
    @Test
    fun knownSitesGetFriendlyLabels() {
        mapOf(
            "https://www.youtube.com/watch?v=abc" to "YouTube",
            "https://youtu.be/abc" to "YouTube",
            "https://music.youtube.com/watch?v=abc" to "YouTube",
            "https://m.youtube.com/shorts/abc" to "YouTube",
            "https://soundcloud.com/artist/track" to "SoundCloud",
            "https://on.soundcloud.com/xyz" to "SoundCloud",
            "https://www.tiktok.com/@user/video/1" to "TikTok",
            "https://vm.tiktok.com/xyz/" to "TikTok",
            "https://vimeo.com/123" to "Vimeo",
            "https://archive.org/details/item" to "Archive",
        ).forEach { (url, label) -> assertEquals(url, label, hostLabel(url)) }
    }

    @Test
    fun otherSitesShowTheBareHost() {
        assertEquals("bandcamp.com", hostLabel("https://www.bandcamp.com/track/x"))
        assertEquals("example.org", hostLabel(" https://Example.org/a "))
        assertEquals("notyoutube.com", hostLabel("https://notyoutube.com/watch"))
    }

    @Test
    fun linksWithoutAHostGiveNoLabel() {
        assertNull(hostLabel("not a link"))
        assertNull(hostLabel("youtube.com/watch?v=abc"))
        assertNull(hostLabel(""))
    }
}
