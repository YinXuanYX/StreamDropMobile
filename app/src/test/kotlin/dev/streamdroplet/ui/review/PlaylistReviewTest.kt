package dev.streamdroplet.ui.review

import dev.streamdroplet.data.GroupKind
import dev.streamdroplet.domain.Analysis
import dev.streamdroplet.domain.AudioFormat
import dev.streamdroplet.domain.CollectionInfo
import dev.streamdroplet.domain.DownloadDefaults
import dev.streamdroplet.domain.Links
import dev.streamdroplet.domain.MediaKind
import dev.streamdroplet.domain.MediaInfoParser
import dev.streamdroplet.domain.OutputChoice
import dev.streamdroplet.domain.PlaylistRow
import dev.streamdroplet.domain.Requests
import dev.streamdroplet.domain.SourceKind
import dev.streamdroplet.domain.SourceRef
import dev.streamdroplet.domain.VideoContainer
import dev.streamdroplet.domain.VideoQuality
import dev.streamdroplet.queue.GroupItem
import dev.streamdroplet.queue.GroupSpec
import dev.streamdroplet.queue.JobLabel
import dev.streamdroplet.ui.home.HomeViewModel
import java.io.File
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class PlaylistReviewTest {
    private val dispatcher = StandardTestDispatcher()
    private val fixture = File("../domain/src/test/resources/analysis/youtube-playlist.json").readText()
    private val playlistUrl = "https://www.youtube.com/playlist?list=UUSHSMOQeBJ2RAnuFungnQOxLg"
    private val analyses = mutableMapOf<String, suspend () -> Analysis>()
    private val windows = mutableListOf<Pair<String, IntRange>>()
    private var window: suspend (IntRange) -> CollectionInfo = { error("No more") }
    private val inserts = mutableListOf<Pair<GroupSpec, List<GroupItem>>>()
    private var starts = 0
    private var defaultsReads = 0
    private var defaults: suspend () -> DownloadDefaults = { DownloadDefaults() }
    private val review = ReviewViewModel(
        emptyFlow(),
        { group, items -> inserts.add(group to items) },
        { starts++ },
        { source -> analyses.getValue(source.input)() },
        { defaultsReads++; defaults() },
        { source, range -> windows.add(source.input to range); window(range) }
    )
    private val home = HomeViewModel(emptyFlow(), review::open)

    private val page: PlaylistPage get() = (review.screen as Review.Playlist).top
    private val loaded: PlaylistPage.Loaded get() = page as PlaylistPage.Loaded

    private fun parse(json: String, firstIndex: Int = 1) = MediaInfoParser.parse(json, firstIndex)

    private fun videoId(n: Int) = "v" + n.toString().padStart(10, '0')

    private fun entries(range: IntRange) = range.joinToString(",") {
        """{"_type": "url", "id": "${videoId(it)}", "url": "https://www.youtube.com/watch?v=${videoId(it)}", "title": "T$it"}"""
    }

    @Before fun setup() {
        Dispatchers.setMain(dispatcher)
        analyses[playlistUrl] = { parse(fixture) }
    }

    @After fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun openFixture() {
        home.onPasted(playlistUrl)
        home.onContinue()
        dispatcher.scheduler.advanceUntilIdle()
    }

    @Test
    fun aPlaylistLinkOpensPlaylistReviewWithTheAnalysedEntries() {
        home.onPasted("Watch these\n$playlistUrl")
        home.onContinue()
        assertNull(home.draft)
        assertEquals(PlaylistPage.Loading(Links.parse(playlistUrl).links.single()), page)

        dispatcher.scheduler.advanceUntilIdle()
        assertEquals("Short videos", loaded.state.title)
        assertEquals(
            listOf("Participate in Blender Fundraiser for 2027", "Default Cube: the Interview", "Blender on Android - #BCON26 Demo"),
            loaded.state.rows.map { it.title }
        )
        assertTrue(loaded.state.allSelected)
    }

    @Test
    fun confirmingQueuesOnePlaylistGroupInPlaylistOrderWithoutActiveItems() {
        openFixture()
        review.toggleAll()
        review.toggle(3)
        review.toggle(1)
        review.toggle(2)
        review.select(OutputChoice.Video(VideoContainer.MP4, VideoQuality.P720))
        val requests = loaded.state.requests
        val active = setOf(Requests.activeKey(requests[1]))

        review.confirm(active, null)
        dispatcher.scheduler.advanceUntilIdle()

        val (group, items) = inserts.single()
        assertEquals(GroupSpec(GroupKind.PLAYLIST, "Short videos", playlistUrl), group)
        assertEquals(listOf(requests[0], requests[2]), items.map { it.request })
        assertTrue(items.all { it.request.streams == null && it.request.output == OutputChoice.Video(VideoContainer.MP4, VideoQuality.P720) })
        assertEquals(
            listOf(
                JobLabel("Participate in Blender Fundraiser for 2027", null, null, null),
                JobLabel("Blender on Android - #BCON26 Demo", null, null, null)
            ),
            items.map { it.label }
        )
        assertEquals(1, starts)
        assertEquals(Submission.Added, review.submission)
    }

    @Test
    fun nothingSelectedOrEverythingActiveQueuesNothing() {
        openFixture()
        review.toggleAll()
        review.confirm(emptySet(), null)
        review.toggleAll()
        review.confirm(loaded.state.requests.map(Requests::activeKey).toSet(), null)
        dispatcher.scheduler.advanceUntilIdle()
        assertTrue(inserts.isEmpty())
        assertEquals(Submission.Ready, review.submission)
    }

    @Test
    fun loadMoreAppendsTheNextWindowAndCanBeRetried() {
        analyses[playlistUrl] = { parse("""{"_type": "playlist", "title": "Long", "entries": [${entries(1..200)}]}""") }
        openFixture()
        assertEquals(201..400, loaded.state.nextWindow)

        review.loadMore()
        assertEquals(PlaylistPage.More.Loading, loaded.more)
        dispatcher.scheduler.advanceUntilIdle()
        assertEquals(PlaylistPage.More.Failed, loaded.more)
        assertEquals(200, loaded.state.rows.size)

        window = { range -> (parse("""{"_type": "playlist", "entries": [${entries(201..260)}]}""", range.first) as Analysis.Collection).info }
        review.loadMore()
        dispatcher.scheduler.advanceUntilIdle()
        assertEquals(PlaylistPage.More.Idle, loaded.more)
        assertEquals((1..260).toList(), loaded.state.rows.map { it.index })
        assertFalse(loaded.state.hasMore)
        assertTrue(loaded.state.allSelected)
        assertEquals(listOf(playlistUrl to 201..400, playlistUrl to 201..400), windows)
    }

    @Test
    fun aNestedPlaylistOpensItsOwnReviewAndBackKeepsTheParentSelection() {
        val tabsUrl = "https://www.youtube.com/@BlenderOfficial/videos"
        val shortsUrl = "https://www.youtube.com/@BlenderOfficial/shorts"
        analyses[tabsUrl] = {
            parse(
                """{"_type": "playlist", "title": "Blender", "entries": [
                    {"_type": "url", "url": "$shortsUrl", "title": "Shorts"},
                    {"_type": "url", "id": "aqz-KE-bpKQ", "url": "https://www.youtube.com/watch?v=aqz-KE-bpKQ", "title": "Bunny"}
                ]}"""
            )
        }
        analyses[shortsUrl] = { parse(fixture) }
        home.onPasted("https://www.youtube.com/@BlenderOfficial")
        home.onContinue()
        dispatcher.scheduler.advanceUntilIdle()
        assertEquals(tabsUrl, loaded.source.input)
        review.toggle(2)
        val nested = loaded.state.rows.first() as PlaylistRow.Nested

        review.openNested(nested)
        assertEquals(PlaylistPage.Loading(nested.source), page)
        dispatcher.scheduler.advanceUntilIdle()
        assertEquals("Short videos", loaded.state.title)
        assertEquals(SourceKind.COLLECTION, loaded.source.kind)

        assertTrue(review.pop())
        assertEquals("Blender", loaded.state.title)
        assertTrue(loaded.state.selected.isEmpty())
        assertFalse(review.pop())
    }

    @Test
    fun savedDefaultsStartEveryPageOfOneReviewAndEditsSurviveNesting() {
        val tabsUrl = "https://www.youtube.com/@BlenderOfficial/videos"
        val shortsUrl = "https://www.youtube.com/@BlenderOfficial/shorts"
        analyses[tabsUrl] = {
            parse(
                """{"_type": "playlist", "title": "Blender", "entries": [
                    {"_type": "url", "url": "$shortsUrl", "title": "Shorts"},
                    {"_type": "url", "id": "aqz-KE-bpKQ", "url": "https://www.youtube.com/watch?v=aqz-KE-bpKQ", "title": "Bunny"}
                ]}"""
            )
        }
        analyses[shortsUrl] = { parse(fixture) }
        val saved = DownloadDefaults(mode = MediaKind.AUDIO, audioFormat = AudioFormat.M4A, m4aBitrate = 128)
        defaults = { saved }
        home.onPasted("https://www.youtube.com/@BlenderOfficial")
        home.onContinue()
        dispatcher.scheduler.advanceUntilIdle()
        assertEquals(OutputChoice.Audio(AudioFormat.M4A, 128), loaded.state.output)
        assertTrue(loaded.state.requests.all { it.embedCover })

        val edited = OutputChoice.Video(VideoContainer.MKV, VideoQuality.P720)
        review.select(edited)
        defaults = { DownloadDefaults(mode = MediaKind.VIDEO) }
        review.openNested(loaded.state.rows.first() as PlaylistRow.Nested)
        dispatcher.scheduler.advanceUntilIdle()
        assertEquals("Short videos", loaded.state.title)
        assertEquals(OutputChoice.Audio(AudioFormat.M4A, 128), loaded.state.output)

        assertTrue(review.pop())
        assertEquals(edited, loaded.state.output)
        assertTrue(loaded.state.requests.none { it.embedCover })
        assertEquals(1, defaultsReads)
    }

    @Test
    fun aFailedOrSingleItemAnalysisCanBeRetried() {
        var attempts = 0
        analyses[playlistUrl] = {
            when (++attempts) {
                1 -> error("Network")
                2 -> parse(File("../domain/src/test/resources/analysis/youtube-aqz-KE-bpKQ.json").readText())
                else -> parse(fixture)
            }
        }
        openFixture()
        assertTrue(page is PlaylistPage.Failed)
        review.retry()
        dispatcher.scheduler.advanceUntilIdle()
        assertTrue(page is PlaylistPage.Failed)
        review.retry()
        dispatcher.scheduler.advanceUntilIdle()
        assertEquals(3, loaded.state.items.size)
    }

    @Test
    fun aResultForAClosedReviewIsDropped() {
        val gate = CompletableDeferred<Unit>()
        analyses[playlistUrl] = { gate.await(); parse(fixture) }
        home.onPasted(playlistUrl)
        home.onContinue()
        dispatcher.scheduler.advanceUntilIdle()
        review.close()
        gate.complete(Unit)
        dispatcher.scheduler.advanceUntilIdle()
        assertNull(review.screen)
    }

    @Test
    fun theSheetHandsAnAnalysedCollectionToPlaylistReview() {
        val set = "https://soundcloud.com/forss/sets/soulhack"
        analyses[set] = { parse("""{"_type": "playlist", "title": "Soulhack", "entries": []}""") }
        val source: SourceRef = Links.parse(set).links.single()
        assertEquals(SourceKind.ITEM, source.kind)

        home.openCollection(source)
        dispatcher.scheduler.advanceUntilIdle()

        assertEquals(SourceKind.COLLECTION, loaded.source.kind)
        assertEquals("Soulhack", loaded.state.title)
        assertTrue(loaded.state.rows.isEmpty())
    }
}
