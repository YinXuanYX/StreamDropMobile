package dev.streamdroplet.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class MediaInfoTest {
    private fun fixture(name: String): String = checkNotNull(javaClass.getResource("/analysis/$name")) { name }.readText()

    private fun item(json: String): MediaInfo = (MediaInfoParser.parse(json) as Analysis.Item).info

    private fun collection(json: String): CollectionInfo = (MediaInfoParser.parse(json) as Analysis.Collection).info

    private val youtube by lazy { item(fixture("youtube-aqz-KE-bpKQ.json")) }

    @Test
    fun readsTheYouTubeVideo() {
        assertEquals("aqz-KE-bpKQ", youtube.id)
        assertEquals("Youtube", youtube.extractorKey)
        assertEquals("Big Buck Bunny 60fps 4K - Official Blender Foundation Short Film", youtube.title)
        assertEquals("Blender", youtube.uploader)
        assertEquals(635.0, youtube.durationSec)
        assertEquals("https://i.ytimg.com/vi_webp/aqz-KE-bpKQ/maxresdefault.webp", youtube.thumbnailUrl)
        assertEquals("not_live", youtube.liveStatus)
        assertEquals("https://www.youtube.com/watch?v=aqz-KE-bpKQ", youtube.webpageUrl)
        assertEquals(61, youtube.formats.size)
    }

    @Test
    fun mapsAVideoFormatFieldByField() {
        val expected = MediaFormat(
            id = "299",
            ext = "mp4",
            vcodec = "avc1.64002A",
            acodec = null,
            width = 1920,
            height = 1080,
            fps = 60.0,
            tbr = 3557.822,
            abr = 0.0,
            asr = null,
            channels = null,
            filesize = 282209171,
            filesizeApprox = 282209109,
            protocol = "https",
            dynamicRange = "SDR",
            languagePreference = -1,
            formatNote = "1080p60, TV-S",
            hasDrm = false,
            isDrc = false
        )
        assertEquals(expected, youtube.formats.single { it.id == "299" })
    }

    @Test
    fun readsAudioOnlyFormatsAndDrcVariants() {
        val audio = youtube.formats.single { it.id == "251" }
        assertNull(audio.vcodec)
        assertEquals("opus", audio.acodec)
        assertEquals(48000, audio.asr)
        assertEquals(2, audio.channels)
        assertFalse(audio.isDrc)

        val drc = youtube.formats.single { it.id == "251-drc" }
        assertNull(drc.vcodec)
        assertTrue(drc.isDrc)
        assertEquals(listOf("139-drc", "249-drc", "250-drc", "140-drc", "251-drc"), youtube.formats.filter { it.isDrc }.map { it.id })
    }

    @Test
    fun readsTheSoundCloudTrackWithApproximateSizesOnly() {
        val track = item(fixture("soundcloud-flickermood.json"))

        assertEquals("Flickermood", track.title)
        assertEquals("Forss", track.uploader)
        assertEquals(213.886, track.durationSec)
        assertEquals("Soundcloud", track.extractorKey)
        assertEquals(listOf("hls_aac_96k", "hls_aac_160k"), track.formats.map { it.id })
        assertEquals(listOf<Long?>(null, null), track.formats.map { it.filesize })
        assertEquals(listOf<Long?>(2566632, 4277720), track.formats.map { it.filesizeApprox })
    }

    @Test
    fun readsThePlaylistAsACollection() {
        val playlist = collection(fixture("youtube-playlist.json"))

        assertEquals("UUSHSMOQeBJ2RAnuFungnQOxLg", playlist.id)
        assertEquals("Short videos", playlist.title)
        assertEquals("Blender", playlist.uploader)
        assertEquals(3, playlist.loadedThrough)
        assertEquals(36, playlist.totalCount)
        assertEquals(
            CollectionEntry(
                1, "ljj8nhLYt6A", "https://www.youtube.com/shorts/ljj8nhLYt6A", "Participate in Blender Fundraiser for 2027", null, false,
                extractorKey = "Youtube"
            ),
            playlist.entries.first()
        )
        assertEquals(listOf(1, 2, 3), playlist.entries.map { it.index })
        assertEquals(listOf(false, false, false), playlist.entries.map { it.isCollection })
    }

    @Test
    fun marksNestedPlaylistsAndChannelTabsAsCollections() {
        val playlist = collection(
            """
            {"_type": "playlist", "id": "UCSMOQeBJ2RAnuFungnQOxLg", "channel": "Blender", "entries": [
                {"_type": "playlist", "id": "PL1", "title": "Nested"},
                {"_type": "url", "url": "https://www.youtube.com/@BlenderOfficial/shorts"},
                {"_type": "url", "url": "https://www.youtube.com/playlist?list=PL2"},
                {"_type": "url", "url": "https://www.youtube.com/watch?v=aqz-KE-bpKQ", "duration": 635}
            ]}
            """
        )

        assertEquals("Blender", playlist.uploader)
        assertEquals(listOf(true, true, true, false), playlist.entries.map { it.isCollection })
        assertEquals(635.0, playlist.entries.last().durationSec)
    }

    @Test
    fun takesEntryIndexesFromRequestedEntriesOrTheWindowStart() {
        val page = """
            {"_type": "playlist", "extractor_key": "YoutubeTab", "playlist_count": 450, "requested_entries": [201, 203], "entries": [
                {"_type": "url", "ie_key": "Youtube", "id": "aaaaaaaaaaa", "url": "https://www.youtube.com/watch?v=aaaaaaaaaaa",
                 "thumbnails": [{"url": "https://i/s.jpg", "width": 120}, {"url": "https://i/m.jpg", "width": 168},
                                {"url": "https://i/l.jpg", "width": 336}, {"url": "https://i/x.jpg"}]},
                {"_type": "url", "id": "bbbbbbbbbbb", "availability": "private", "thumbnail": "https://i/b.jpg"}
            ]}
        """
        val windowed = collection(page)
        assertEquals(listOf(201, 203), windowed.entries.map { it.index })
        assertEquals(203, windowed.loadedThrough)
        assertEquals(450, windowed.totalCount)
        assertEquals("YoutubeTab", windowed.extractorKey)
        assertEquals(listOf("https://i/m.jpg", "https://i/b.jpg"), windowed.entries.map { it.thumbnailUrl })
        assertEquals(listOf("Youtube", null), windowed.entries.map { it.extractorKey })
        assertEquals(listOf(null, "private"), windowed.entries.map { it.availability })

        val unnumbered = (MediaInfoParser.parse(page.replace("\"requested_entries\": [201, 203], ", ""), firstIndex = 401)
            as Analysis.Collection).info
        assertEquals(listOf(401, 402), unnumbered.entries.map { it.index })
        assertEquals(402, unnumbered.loadedThrough)

        val empty = (MediaInfoParser.parse("""{"_type": "playlist", "entries": []}""", firstIndex = 401) as Analysis.Collection).info
        assertEquals(400, empty.loadedThrough)
        assertNull(empty.totalCount)
    }

    @Test
    fun turnsWrongTypedFieldsIntoNulls() {
        val info = item(
            """
            {"id": "x", "extractor_key": "Generic", "title": 42, "uploader": null, "channel": "Fallback", "duration": "635",
             "thumbnail": ["no"], "formats": [
                {"format_id": "a", "width": "1920", "height": 1080.5, "fps": "60", "filesize": "1", "vcodec": "none", "has_drm": "true"},
                {"format_id": "b", "has_drm": true},
                {"ext": "mp4"},
                "not a format"
             ]}
            """
        )

        assertNull(info.title)
        assertEquals("Fallback", info.uploader)
        assertNull(info.durationSec)
        assertNull(info.thumbnailUrl)
        assertEquals(listOf("a", "b"), info.formats.map { it.id })
        val format = info.formats.first()
        assertNull(format.width)
        assertNull(format.height)
        assertNull(format.fps)
        assertNull(format.filesize)
        assertNull(format.vcodec)
        assertFalse(format.hasDrm)
        assertTrue(info.formats.last().hasDrm)
    }

    @Test
    fun rejectsMalformedJsonAndNonObjectRoots() {
        listOf("{\"id\": ", "not json", "[]", "\"text\"", "{\"title\": \"no id\"}").forEach { json ->
            assertThrows(json, IllegalArgumentException::class.java) { MediaInfoParser.parse(json) }
        }
    }
}
