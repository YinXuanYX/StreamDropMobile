package dev.streamdroplet.ui.review

import dev.streamdroplet.domain.AudioFormat
import dev.streamdroplet.domain.Links
import dev.streamdroplet.domain.OutputChoice
import dev.streamdroplet.domain.ParsedLine
import dev.streamdroplet.domain.SourceKind
import dev.streamdroplet.domain.VideoContainer
import dev.streamdroplet.domain.VideoQuality
import dev.streamdroplet.ui.home.HomeMessage
import dev.streamdroplet.ui.home.HomeViewModel
import dev.streamdroplet.domain.DownloadDefaults
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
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
class LinkReviewTest {
    private val review = ReviewViewModel(
        emptyFlow(), { _, _ -> error("Unexpected enqueue") }, { error("Unexpected start") },
        { error("Unexpected analysis") }, { DownloadDefaults() }, { _, _ -> error("Unexpected load more") }
    )
    private val ReviewViewModel.state get() = (screen as? Review.Links)?.state
    private val home = HomeViewModel(emptyFlow(), review::open)

    @Before fun setup() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
    }

    @After fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun pasteAndContinueReviewTheSixLineFixtureInOrder() {
        val batch = checkNotNull(javaClass.getResourceAsStream("/fixtures/batch-6-lines.txt")) {
            "Missing test fixture /fixtures/batch-6-lines.txt"
        }.bufferedReader().use { it.readText() }
        home.onPasted(batch)
        home.onContinue()
        assertNull(home.draft)
        val state = checkNotNull(review.state)
        assertEquals(6, state.rows.size)
        assertEquals(
            listOf("youtube:sO_lhW8av3U", "youtube:ljj8nhLYt6A", "https://archive.org/details/BigBuckBunny_124", "youtube:aqz-KE-bpKQ"),
            state.sources.map { it.key.value }
        )
        assertEquals(1, state.repeats)
        assertEquals(1, (state.rows[4] as ParsedLine.Duplicate).firstLine)
        assertEquals(1, state.notLinks)
        assertEquals(0, state.playlists)
        assertTrue(Links.parse(batch).needsReview)

        val output = OutputChoice.Audio(AudioFormat.MP3, 192)
        review.select(output)
        review.remove(state.sources.first().key)
        val remaining = checkNotNull(review.state)
        assertEquals(state.sources.drop(1), remaining.sources)
        assertEquals(3, remaining.sources.size)
        assertEquals(output, remaining.output)
        assertEquals(1, remaining.repeats)
        review.close()
        assertNull(review.state)
        assertEquals(batch, home.text)
    }

    @Test
    fun reviewLabelsKeepVideoIdsAndOmitCredentialsAndPrivateQueryValues() {
        val parsed = Links.parse("https://youtu.be/aqz-KE-bpKQ?si=test https://user:pass@Example.org/one?token=secret#fragment")
        assertEquals(
            listOf("youtube.com" to "/watch?v=aqz-KE-bpKQ", "example.org" to "/one"),
            parsed.links.map { it.key.reviewAddress() }
        )
    }

    @Test
    fun aliasesOnOneLineRouteToReviewEvenWhenOnlyOneSourceIsUnique() {
        val parsed = Links.parse("\nhttps://youtu.be/aqz-KE-bpKQ https://youtube.com/watch?v=aqz-KE-bpKQ&si=x")
        assertTrue(parsed.needsReview)
        review.open(parsed)
        val state = checkNotNull(review.state)
        assertEquals(2, (state.rows.last() as ParsedLine.Duplicate).firstLine)
        review.remove(state.sources.single().key)
        assertTrue(checkNotNull(review.state).sources.isEmpty())
    }

    @Test
    fun collectionsAreVisibleButCannotEnterTheBatch() {
        home.onTextChange("https://youtube.com/playlist?list=PL123\nhttps://youtube.com/@BlenderOfficial\nhttps://example.com/one")
        home.onContinue()
        val state = checkNotNull(review.state)
        assertEquals(3, state.rows.size)
        assertEquals(2, state.playlists)
        assertEquals("https://example.com/one", state.sources.single().input)
        review.remove((state.rows.first() as ParsedLine.Link).source.key)
        assertEquals(state, review.state)
    }

    @Test
    fun newShareReplacesSelectionAndRemovedRows() {
        review.open(Links.parse("https://a.example https://b.example"))
        review.select(OutputChoice.Audio(AudioFormat.FLAC, null))
        review.remove(checkNotNull(review.state).sources.first().key)
        review.open(Links.parse("https://c.example https://d.example"))
        val next = checkNotNull(review.state)
        assertEquals(listOf("https://c.example", "https://d.example"), next.sources.map { it.input })
        assertEquals(OutputChoice.Video(VideoContainer.MP4, VideoQuality.P1080), next.output)
    }

    @Test
    fun singleLinkAndNoLinkStillUseTheOriginalRoutes() {
        home.onPasted("A caption\nhttps://youtu.be/aqz-KE-bpKQ")
        home.onContinue()
        assertNull(review.screen)
        val draft = checkNotNull(home.draft)
        assertFalse(draft.opensReview)
        assertEquals(SourceKind.ITEM, draft.links.single().kind)
        home.onSheetDismiss()
        home.onPasted("No links here")
        home.onContinue()
        assertNull(home.draft)
        assertNull(review.screen)
        assertEquals(HomeMessage.NO_LINK, home.message)
    }
}
