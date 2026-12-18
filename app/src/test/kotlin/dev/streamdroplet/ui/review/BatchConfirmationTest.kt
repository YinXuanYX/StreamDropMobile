package dev.streamdroplet.ui.review

import dev.streamdroplet.domain.AudioFormat
import dev.streamdroplet.domain.DownloadDefaults
import dev.streamdroplet.domain.DownloadRequest
import dev.streamdroplet.domain.MediaKind
import dev.streamdroplet.domain.OutputChoice
import dev.streamdroplet.domain.Links
import dev.streamdroplet.domain.Requests
import dev.streamdroplet.queue.GroupItem
import dev.streamdroplet.queue.GroupSpec
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class BatchConfirmationTest {
    private val dispatcher = StandardTestDispatcher()
    private val links = Links.parse("https://example.com/a https://example.com/b")
    private val inserts = mutableListOf<List<DownloadRequest>>()
    private var starts = 0
    private val model = reviewModel({ _, items -> inserts.add(items.map { it.request }) }, { starts++ })

    private fun reviewModel(
        enqueue: suspend (GroupSpec, List<GroupItem>) -> Unit,
        start: () -> Unit,
        defaults: suspend () -> DownloadDefaults = { DownloadDefaults() }
    ) = ReviewViewModel(emptyFlow(), enqueue, start, { error("No engine") }, defaults, { _, _ -> error("No engine") })

    private val ReviewViewModel.state get() = (screen as? Review.Links)?.state

    @Before fun setup() {
        Dispatchers.setMain(dispatcher)
        model.open(links)
        dispatcher.scheduler.advanceUntilIdle()
    }

    @After fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun permissionResultAndDoubleTapSubmitOneSnapshotExcludingActiveJobs() {
        var prompts = 0
        val requests = checkNotNull(model.state).requests
        val active = setOf(Requests.activeKey(requests.first()))
        model.confirm(active) { prompts++ }
        model.confirm(active) { prompts++ }
        assertEquals(1, prompts)
        assertTrue(inserts.isEmpty())
        model.proceed()
        model.proceed()
        model.confirm(emptySet(), null)
        dispatcher.scheduler.advanceUntilIdle()
        assertEquals(listOf(requests.drop(1)), inserts)
        assertEquals(1, starts)
        assertEquals(Submission.Added, model.submission)
    }

    @Test
    fun replacingTheReviewDiscardsUnconfirmedRequests() {
        model.confirm(emptySet()) {}
        model.open(Links.parse("https://example.org/1 https://example.org/2"))
        model.proceed()
        dispatcher.scheduler.advanceUntilIdle()
        assertTrue(inserts.isEmpty())
        assertEquals(Submission.Ready, model.submission)
    }

    @Test
    fun startFailureRetriesOnlyTheServiceEvenIfAllJobsAreNowActive() {
        val retry = reviewModel({ _, items -> inserts.add(items.map { it.request }) }, {
            if (++starts == 1) error("Service unavailable")
        })
        retry.open(links)
        dispatcher.scheduler.advanceUntilIdle()
        retry.confirm(emptySet(), null)
        dispatcher.scheduler.advanceUntilIdle()
        assertEquals(Submission.StartFailed, retry.submission)
        retry.confirm(inserts.single().map(Requests::activeKey).toSet(), null)
        assertEquals(Submission.Added, retry.submission)
        assertEquals(1, inserts.size)
        assertEquals(2, starts)
    }

    @Test
    fun failedInsertLeavesReviewEditableAndDoesNotStartTheService() {
        val failed = reviewModel({ _, _ -> error("Insert failed") }, { starts++ })
        failed.open(links)
        dispatcher.scheduler.advanceUntilIdle()
        failed.confirm(emptySet(), null)
        dispatcher.scheduler.advanceUntilIdle()
        assertEquals(Submission.InsertFailed, failed.submission)
        failed.remove(links.links.first().key)
        assertEquals(1, failed.state?.requests?.size)
        assertEquals(0, starts)
    }

    @Test
    fun savedDefaultsArriveBeforeAnyEditOrConfirmAndNeverReplaceAChoice() {
        val saved = CompletableDeferred<DownloadDefaults>()
        val slow = reviewModel({ _, items -> inserts.add(items.map { it.request }) }, { starts++ }, { saved.await() })
        slow.open(links)
        dispatcher.scheduler.advanceUntilIdle()
        slow.select(OutputChoice.Audio(AudioFormat.FLAC, null))
        slow.remove(links.links.first().key)
        slow.confirm(emptySet(), null)
        dispatcher.scheduler.advanceUntilIdle()
        assertTrue(inserts.isEmpty())
        assertEquals(2, slow.state?.sources?.size)

        saved.complete(DownloadDefaults(mode = MediaKind.AUDIO, audioFormat = AudioFormat.MP3, mp3Bitrate = 192, embedCoverAudio = false))
        dispatcher.scheduler.advanceUntilIdle()
        assertEquals(OutputChoice.Audio(AudioFormat.MP3, 192), slow.state?.output)

        slow.select(OutputChoice.Audio(AudioFormat.OPUS, null))
        dispatcher.scheduler.advanceUntilIdle()
        slow.confirm(emptySet(), null)
        dispatcher.scheduler.advanceUntilIdle()
        val queued = inserts.single()
        assertEquals(2, queued.size)
        assertTrue(queued.all { it.output == OutputChoice.Audio(AudioFormat.OPUS, null) && !it.embedCover })
    }

    @Test
    fun closingBeforeTheDefaultsArriveKeepsTheReviewClosed() {
        val saved = CompletableDeferred<DownloadDefaults>()
        val slow = reviewModel({ _, _ -> error("Unexpected enqueue") }, { error("Unexpected start") }, { saved.await() })
        slow.open(links)
        dispatcher.scheduler.advanceUntilIdle()
        slow.close()
        saved.complete(DownloadDefaults(mode = MediaKind.AUDIO))
        dispatcher.scheduler.advanceUntilIdle()
        assertNull(slow.screen)
    }

    @Test
    fun unreadableDefaultsFallBackToTheBuiltInChoice() {
        val broken = reviewModel({ _, items -> inserts.add(items.map { it.request }) }, { starts++ }, { error("Disk") })
        broken.open(links)
        dispatcher.scheduler.advanceUntilIdle()
        assertEquals(DownloadDefaults().reviewChoice(), broken.state?.output)
        broken.confirm(emptySet(), null)
        dispatcher.scheduler.advanceUntilIdle()
        assertEquals(2, inserts.single().size)
    }
}
