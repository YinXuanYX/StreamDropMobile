package dev.streamdroplet.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaylistReviewStateTest {
    private val playlistLink = Links.parse("https://www.youtube.com/playlist?list=PL1").links.single()

    private fun fixture(name: String): String = checkNotNull(javaClass.getResource("/analysis/$name")) { name }.readText()

    private fun collection(json: String, firstIndex: Int = 1) = (MediaInfoParser.parse(json, firstIndex) as Analysis.Collection).info

    private fun videoId(n: Int) = "v" + n.toString().padStart(10, '0')

    private fun page(range: IntRange, total: Int? = null, ids: (Int) -> String = ::videoId): CollectionInfo {
        val entries = range.joinToString(",") { """{"_type": "url", "id": "${ids(it)}", "url": "https://www.youtube.com/watch?v=${ids(it)}", "title": "T$it"}""" }
        val count = total?.let { "\"playlist_count\": $it, " }.orEmpty()
        return collection("""{"_type": "playlist", "extractor_key": "YoutubeTab", $count"entries": [$entries]}""", firstIndex = range.first)
    }

    @Test
    fun theFixturePlaylistListsEveryShortInOrderAllSelected() {
        val state = PlaylistReviewState.of(playlistLink, collection(fixture("youtube-playlist.json")))

        assertEquals("Short videos", state.title)
        assertEquals("Blender", state.uploader)
        assertEquals(
            listOf("Participate in Blender Fundraiser for 2027", "Default Cube: the Interview", "Blender on Android - #BCON26 Demo"),
            state.rows.map { it.title }
        )
        assertEquals(listOf("youtube:ljj8nhLYt6A", "youtube:YsKxkP_kGbE", "youtube:EycY6jDFK74"), state.items.map { it.source.key.value })
        assertTrue(state.allSelected)
        assertFalse(state.hasMore)
        assertNull(state.nextWindow)
    }

    @Test
    fun unavailableNestedAndRepeatedEntriesFollowTheirRules() {
        val info = collection(
            """
            {"_type": "playlist", "extractor_key": "YoutubeTab", "entries": [
                {"_type": "url", "id": "aqz-KE-bpKQ", "url": "https://www.youtube.com/watch?v=aqz-KE-bpKQ", "title": "Bunny", "duration": 635},
                {"_type": "url", "id": "PrivateVid1", "url": "https://www.youtube.com/watch?v=PrivateVid1", "title": "[Private video]"},
                {"_type": "url", "id": "DeletedVid1", "url": "https://www.youtube.com/watch?v=DeletedVid1", "title": "[Deleted video]"},
                {"_type": "url", "ie_key": "Youtube", "id": "NoUrlVideo1", "title": "No url"},
                {"_type": "url", "url": "https://www.youtube.com/@BlenderOfficial/shorts", "title": "Shorts"},
                {"_type": "url", "id": "aqz-KE-bpKQ", "url": "https://youtu.be/aqz-KE-bpKQ", "title": "Bunny again"},
                {"_type": "url", "id": "Members0001", "url": "https://www.youtube.com/watch?v=Members0001", "availability": "subscriber_only"},
                {"_type": "playlist", "id": "PLnested", "title": "Nested without url"}
            ]}
            """
        )
        val state = PlaylistReviewState.of(playlistLink, info)

        assertEquals(listOf(1, 2, 3, 4, 5, 7, 8), state.rows.map { it.index })
        assertEquals(
            listOf(
                PlaylistRow.Item::class, PlaylistRow.Unavailable::class, PlaylistRow.Unavailable::class, PlaylistRow.Item::class,
                PlaylistRow.Nested::class, PlaylistRow.Unavailable::class, PlaylistRow.Unavailable::class
            ),
            state.rows.map { it::class }
        )
        assertEquals("[Private video]", state.rows[1].title)
        assertEquals("https://www.youtube.com/watch?v=NoUrlVideo1", state.items[1].source.input)
        val nested = state.rows[4] as PlaylistRow.Nested
        assertEquals(SourceKind.COLLECTION, nested.source.kind)
        assertEquals("youtube-channel:@blenderofficial/shorts", nested.source.key.value)
        assertEquals(setOf(1, 4), state.selected)
        assertEquals(state, state.toggle(2).toggle(5).toggle(99))
    }

    @Test
    fun otherSitesWithoutAnEntryUrlAreUnavailable() {
        val info = collection(
            """{"_type": "playlist", "extractor_key": "SoundcloudSet", "entries": [
                {"_type": "url", "ie_key": "Soundcloud", "id": "12345678901"},
                {"_type": "url", "url": "https://soundcloud.com/forss/flickermood", "title": "Flickermood", "duration": 213.886}
            ]}"""
        )
        val state = PlaylistReviewState.of(Links.parse("https://soundcloud.com/forss/sets/s").links.single(), info)

        assertTrue(state.rows.first() is PlaylistRow.Unavailable)
        assertEquals(listOf("https://soundcloud.com/forss/flickermood"), state.requests.map { it.source.input })
    }

    @Test
    fun requestsFollowPlaylistOrderAndTheGroupOutputWhateverTheTickOrder() {
        val state = PlaylistReviewState.of(playlistLink, page(1..5)).toggleAll()
        assertTrue(state.selected.isEmpty())

        val audio = OutputChoice.Audio(AudioFormat.MP3, 192)
        val picked = state.toggle(4).toggle(1).toggle(3).copy(output = audio)
        val requests = picked.requests

        assertEquals(listOf(videoId(1), videoId(3), videoId(4)).map { "youtube:$it" }, requests.map { it.source.key.value })
        assertTrue(requests.all { it.output == audio && it.streams == null && it.embedCover })
        assertEquals(requests.drop(1), picked.pending(setOf(Requests.activeKey(requests.first()))))
        assertFalse(picked.allSelected)
        assertTrue(picked.toggleAll().allSelected)

        val video = picked.copy(output = OutputChoice.Video(VideoContainer.MP4, VideoQuality.P720)).requests
        assertTrue(video.none { it.embedCover })
        assertEquals(requests.map { it.source }, video.map { it.source })
    }

    @Test
    fun aFullPageOffersTheNextWindowAndAppendsInOrder() {
        val first = PlaylistReviewState.of(playlistLink, page(1..200))
        assertTrue(first.hasMore)
        assertEquals(201..400, first.nextWindow)

        val second = first.append(page(201..400))
        assertEquals((1..400).toList(), second.rows.map { it.index })
        assertEquals(400, second.loadedThrough)
        assertTrue("Every earlier item was selected, so the new items join", second.allSelected)
        assertEquals(401..600, second.nextWindow)

        val third = second.append(page(401..450))
        assertFalse(third.hasMore)
        assertNull(third.nextWindow)
        assertEquals(450, third.items.size)
    }

    @Test
    fun loadedItemsStayUnselectedAfterAPartialSelection() {
        val first = PlaylistReviewState.of(playlistLink, page(1..200)).toggle(7)
        val second = first.append(page(201..400))

        assertEquals(first.selected, second.selected)
        assertEquals(199, second.requests.size)
    }

    @Test
    fun repeatsAcrossPagesAreListedOnceAndTheTotalEndsPaging() {
        val first = PlaylistReviewState.of(playlistLink, page(1..200, total = 400))
        val second = first.append(page(201..400, total = 400) { if (it == 250) videoId(3) else videoId(it) })

        assertEquals(399, second.rows.size)
        assertEquals(1, second.rows.count { it is PlaylistRow.Item && it.source.key.value == "youtube:${videoId(3)}" })
        assertFalse("The playlist has 400 entries and all are loaded", second.hasMore)

        val repeatedInPage = PlaylistReviewState.of(playlistLink, page(1..3) { videoId(1) })
        assertEquals(listOf(1), repeatedInPage.rows.map { it.index })
    }

    @Test
    fun anEmptyWindowEndsPaging() {
        val first = PlaylistReviewState.of(playlistLink, page(1..200))
        val empty = collection("""{"_type": "playlist", "entries": []}""", firstIndex = 201)

        val after = first.append(empty)
        assertEquals(first.rows, after.rows)
        assertEquals(200, after.loadedThrough)
        assertFalse(after.hasMore)
    }

    @Test
    fun savedDefaultsSetTheOutputAndCoverOfEveryRequestAndSurviveLoadMore() {
        val defaults = DownloadDefaults(mode = MediaKind.AUDIO, audioFormat = AudioFormat.OPUS, embedCoverAudio = false)
        val first = PlaylistReviewState.of(playlistLink, page(1..200), defaults)
        assertEquals(OutputChoice.Audio(AudioFormat.OPUS, null), first.output)
        assertTrue(first.requests.none { it.embedCover })

        val chosen = OutputChoice.Audio(AudioFormat.MP3, 256)
        val next = first.copy(output = chosen).append(page(201..210))
        assertEquals(210, next.requests.size)
        assertTrue(next.requests.all { it.output == chosen && !it.embedCover })
        assertTrue(next.copy(defaults = DownloadDefaults()).requests.all { it.embedCover })
    }
}
